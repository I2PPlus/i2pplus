package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SHA256Generator;
import net.i2p.crypto.SigType;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * <p>Container for cryptographic keys and certificate as used by I2P identities.
 * <p>KeysAndCert provides the fundamental cryptographic identity components:</p>
 * <ul>
 * <li><strong>Public Key:</strong> Encryption key for encrypted communication</li>
 * <li><strong>Signing Public Key:</strong> Key for verifying signatures and identity</li>
 * <li><strong>Certificate:</strong> Optional metadata about the keys and identity</li>
 * <li><strong>Cached Hash:</strong> Pre-computed SHA-256 hash for efficient identification</li>
 * </ul>
 * <p><strong>Structure:</strong></p>
 * <ul>
 * <li>Public key (variable length, typically 256 bytes for ElGamal)</li>
 * <li>Signing public key (variable length, typically 128 bytes for DSA, 32 bytes for Ed25519)</li>
 * <li>Certificate (type + length + payload)</li>
 * <li>Optional padding for consistent serialization</li>
 * </ul>
 * <p><strong>Usage:</strong></p>
 * <ul>
 * <li><strong>Base Class:</strong> Extended by {@link Destination} and {@link net.i2p.data.router.RouterIdentity}</li>
 * <li><strong>Identity:</strong> Forms the core of I2P cryptographic identities</li>
 * <li><strong>Verification:</strong> Provides keys for signature verification</li>
 * <li><strong>Encryption:</strong> Contains encryption key for secure communication</li>
 * </ul>
 * <p><strong>Key Types:</strong></p>
 * <ul>
 * <li><strong>Encryption:</strong> ElGamal 2048-bit (legacy) or ECIES X25519 (modern)</li>
 * <li><strong>Signing:</strong> DSA-SHA1 (legacy), ECDSA-P256, or EdDSA-Ed25519 (modern)</li>
 * <li><strong>Certificates:</strong> NULL, HIDDEN, SIGNED, MULTIPLE, or KEY types</li>
 * </ul>
 * <p><strong>Immutability:</strong></p>
 * <ul>
 * <li>As of 0.9.9, instances are immutable after keys and certificate are set</li>
 * <li>Attempts to modify will throw {@link IllegalStateException}</li>
 * <li>Ensures thread safety and prevents accidental corruption</li>
 * </ul>
 * <p><strong>History:</strong></p>
 * <ul>
 * <li>Implemented in 0.8.2 and retrofitted over existing Destination and RouterIdentity classes</li>
 * <li>No functional difference between Destination and RouterIdentity at this level</li>
 * <li>Provides unified interface for identity management across I2P</li>
 * </ul>
 *
 * @since 0.8.2
 */
public class KeysAndCert extends DataStructureImpl {
    /**
     * <p>Constructor. An empty key and certificate set, ready for {@link #readBytes} or for
     * the subclasses to populate field by field.
     */
    public KeysAndCert() {}

    /** <p>Public encryption key. */
    protected PublicKey _publicKey;
    /** <p>Public signing key. */
    protected SigningPublicKey _signingKey;
    /** <p>Certificate specifying key types and metadata. */
    protected Certificate _certificate;
    /** <p>Cached calculated hash value. */
    private Hash __calculatedHash;
    /**
     * <p>Cached key certificate, created lazily from {@link #_certificate} when
     * that is a plain CERTIFICATE_TYPE_KEY Certificate. null when there is
     * nothing to cache. Volatile so a racy double-creation is harmless.
     */
    private volatile KeyCertificate __keyCertificate;
    /** <p>If compressed, 32 bytes only. */
    private byte[] _padding;

    /**
     * <p>If compressed, the padding size / 32, else 0.
     *
     * @since 0.9.62
     */
    protected int _paddingBlocks;

    /** <p>Compressed padding block length in bytes. */
    private static final int PAD_COMP_LEN = 32;
    /**
     * <p>Hash bytes needed for the 8-char b32 hash prefix in {@link #toString()}.
     * 8 b32 chars carry 40 bits, and 5 bytes is the smallest input that
     * produces a full 8 chars.
     */
    private static final int B32_PREFIX_BYTES = 5;
    /** <p>Logger instance. */
    private static final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(KeysAndCert.class);

    /**
     * <p>Certificate for this identity.
     *
     * @return the certificate authorizing this identity's keys
     */
    public Certificate getCertificate() {
        return _certificate;
    }

    /**
     * <p>Certificate to set.
     *
     * @param cert the certificate to store, which also supplies the signature and encryption types
     * @throws IllegalStateException if was already set
     */
    public void setCertificate(Certificate cert) {
        if (_certificate != null) throw new IllegalStateException();
        _certificate = cert;
    }

    /**
     * <p>Signature type from the certificate.
     *
     * @return null if not set or unknown
     * @since 0.9.17
     */
    public SigType getSigType() {
        Certificate cert = _certificate;
        if (cert == null) return null;
        KeyCertificate kcert = getKeyCertificate(cert);
        return (kcert != null) ? kcert.getSigType() : SigType.DSA_SHA1;
    }

    /**
     * <p>Encryption type from the certificate.
     *
     * @return null if not set or unknown
     * @since 0.9.42
     */
    public EncType getEncType() {
        Certificate cert = _certificate;
        if (cert == null) return null;
        KeyCertificate kcert = getKeyCertificate(cert);
        return (kcert != null) ? kcert.getEncType() : EncType.ELGAMAL_2048;
    }

    /**
     * <p>Up-convert the certificate to a KeyCertificate, caching the result.
     * The cache avoids a new KeyCertificate allocation on every identity-type
     * query for identities holding a plain CERTIFICATE_TYPE_KEY Certificate
     * ({@link net.i2p.data.KeyCertificate#toKeyCertificate} already returns itself).
     *
     * @param cert the non-null certificate
     * @return the key certificate, or null if the certificate is not of type
     * CERTIFICATE_TYPE_KEY or its payload is too short
     */
    private KeyCertificate getKeyCertificate(Certificate cert) {
        if (cert.getCertificateType() != Certificate.CERTIFICATE_TYPE_KEY) return null;
        KeyCertificate rv = __keyCertificate;
        if (rv != null) return rv;
        try {
            rv = cert.toKeyCertificate();
        } catch (DataFormatException dfe) {
            // invalid certificate format, caller uses the default
            return null;
        }
        __keyCertificate = rv;
        return rv;
    }

    /**
     * <p>Valid for RouterIdentities. May contain random padding for Destinations.
     *
     * @return the public key
     * @since 0.9.42
     */
    public PublicKey getPublicKey() {
        return _publicKey;
    }

    /**
     * <p>Public key to set.
     *
     * @param key the public key to store
     * @throws IllegalStateException if was already set
     */
    public void setPublicKey(PublicKey key) {
        if (_publicKey != null) throw new IllegalStateException();
        _publicKey = key;
    }

    /**
     * <p>Signing public key for this identity.
     *
     * @return the signing public key
     */
    public SigningPublicKey getSigningPublicKey() {
        return _signingKey;
    }

    /**
     * <p>Signing public key to set.
     *
     * @param key the signing public key to store
     * @throws IllegalStateException if was already set
     */
    public void setSigningPublicKey(SigningPublicKey key) {
        if (_signingKey != null) throw new IllegalStateException();
        _signingKey = key;
    }

    /**
     * <p>Padding bytes for key alignment.
     *
     * @return the padding in full, expanded from the single stored block when
     *         more than one block was compressed, or null when none was set
     * @since 0.9.16
     */
    public byte[] getPadding() {
        if (_paddingBlocks <= 1) {
            return _padding;
        }
        byte[] rv = new byte[PAD_COMP_LEN * _paddingBlocks];
        for (int i = 0; i < _paddingBlocks; i++) {
            System.arraycopy(_padding, 0, rv, i * PAD_COMP_LEN, PAD_COMP_LEN);
        }
        return rv;
    }

    /**
     * <p>Padding bytes to set.
     * <p>Padding is what fills a key slot a typed key does not: 256 minus the
     * encryption key length, plus 128 minus the signing key length when that
     * key is the shorter one. A destination with a 32-byte X25519 key and a
     * 32-byte Ed25519 key therefore carries 320 bytes of it.
     *
     * @param padding the padding to store, compressed on store if it is two or
     * more identical 32-byte blocks, see {@link #isCompressible}
     * @throws IllegalStateException if was already set
     * @since 0.9.12
     */
    public void setPadding(byte[] padding) {
        if (_padding != null) {
            throw new IllegalStateException();
        }
        _padding = padding;
        compressPadding();
    }

    /**
     * <p>Is the padding compressed?
     *
     * @return true when the padding is held as one 32-byte block that stands
     *         for several, so {@link #getPadding()} returns an expanded copy
     * @since 0.9.66
     */
    public boolean isCompressible() {
        return _paddingBlocks > 1;
    }

    /**
     * <p>Reads the keys and certificate from an input stream.
     *
     * @throws IllegalStateException if data already set
     */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        if (_publicKey != null || _signingKey != null || _certificate != null) throw new IllegalStateException();
        PublicKey pk = PublicKey.create(in);
        SigningPublicKey spk = SigningPublicKey.create(in);
        Certificate cert = Certificate.create(in);
        if (cert.getCertificateType() == Certificate.CERTIFICATE_TYPE_KEY) {
            // convert PK and SPK to new PK and SPK and padding
            KeyCertificate kcert = cert.toKeyCertificate();
            _publicKey = pk.toTypedKey(kcert);
            _signingKey = spk.toTypedKey(kcert);
            byte[] pad1 = pk.getPadding(kcert);
            byte[] pad2 = spk.getPadding(kcert);
            _padding = combinePadding(pad1, pad2);
            compressPadding();
            _certificate = kcert;
        } else {
            _publicKey = pk;
            _signingKey = spk;
            _certificate = cert;
        }
    }

    /**
     * <p>Combines two padding arrays.
     *
     * @param pad1 the first padding array, whose bytes lead the result
     * @param pad2 the second padding array, whose bytes follow those of pad1
     * @return null if both are null
     * @since 0.9.42
     */
    protected static byte[] combinePadding(byte[] pad1, byte[] pad2) {
        if (pad1 == null) return pad2;
        if (pad2 == null) return pad1;
        byte[] rv = new byte[pad1.length + pad2.length];
        System.arraycopy(pad1, 0, rv, 0, pad1.length);
        System.arraycopy(pad2, 0, rv, pad1.length, pad2.length);
        return rv;
    }

    /**
     * <p>Compresses the padding if, and only if, it is two or more identical
     * 32-byte blocks: the first block is kept and {@link #_paddingBlocks}
     * records how many were written, and {@link #getPadding()} and
     * {@link #writePaddingBytes} expand it back out. Identity generation
     * repeats one random 32-byte block rather than filling the padding with
     * independent random bytes, precisely so that this fires - a 320-byte
     * padding of ten identical blocks costs 32 bytes of memory.
     * <p>This only does the padding, does not compress the unused 256 byte LS public key.
     * Savings is 288 bytes for RI and 64 bytes for LS.
     *
     * @since 0.9.62
     */
    private void compressPadding() {
        _paddingBlocks = 0;
        // > 32 and a mult. of 32
        if (_padding == null || _padding.length <= 32 || (_padding.length & (PAD_COMP_LEN - 1)) != 0) {
            return;
        }
        int blks = _padding.length / PAD_COMP_LEN;
        for (int i = 1; i < blks; i++) {
            if (!DataHelper.eq(_padding, 0, _padding, i * PAD_COMP_LEN, PAD_COMP_LEN)) {
                return;
            }
        }
        byte[] comp = new byte[PAD_COMP_LEN];
        System.arraycopy(_padding, 0, comp, 0, PAD_COMP_LEN);
        _padding = comp;
        _paddingBlocks = blks;
    }

    /**
     * <p>Writes the padding into a buffer, expanding it first if it was
     * compressed to one 32-byte block, so the bytes on the wire are always the
     * full {@link #getPadding()} length.
     *
     * @param target the buffer receiving the padding
     * @param off the offset in target at which to start writing
     * @return the new offset, past the padding that was written
     * @since 0.9.62
     */
    protected int writePaddingBytes(byte[] target, int off) {
        if (_padding == null) return off;
        if (_paddingBlocks > 1) {
            for (int i = 0; i < _paddingBlocks; i++) {
                System.arraycopy(_padding, 0, target, off, _padding.length);
                off += PAD_COMP_LEN;
            }
        } else {
            System.arraycopy(_padding, 0, target, off, _padding.length);
            off += _padding.length;
        }
        return off;
    }

    /** <p>Writes the keys and certificate to an output stream. */
    @Override
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if ((_certificate == null) || (_publicKey == null) || (_signingKey == null)) throw new DataFormatException("Not enough data to format the router identity");
        _publicKey.writeBytes(out);
        if (_padding != null) {
            if (_paddingBlocks <= 1) {
                out.write(_padding);
            } else {
                for (int i = 0; i < _paddingBlocks; i++) {
                    out.write(_padding, 0, PAD_COMP_LEN);
                }
            }
        } else if (_signingKey.length() < _signingKey.getType().getPubkeyLen() || _publicKey.length() < _publicKey.getType().getPubkeyLen()) {
            throw new DataFormatException("No padding set");
        }
        _signingKey.writeTruncatedBytes(out);
        _certificate.writeBytes(out);
    }

    /**
     * <p>Number of bytes written by {@link #writeBytes(OutputStream)}, the
     * certificate included.
     * <p>Wire layout: [public key][padding][signing key, at most 128 bytes]
     * [certificate]. The two key slots are the legacy sizes, 256 bytes for the
     * ElGamal encryption key and 128 for the DSA signing key, and a typed key
     * is fitted to its slot one of two ways.
     * <ul>
     * <li>A key shorter than its slot is padded up to it. Encryption keys:
     * EC P256 64, P384 96, P521 132, X25519 and the three ML-KEM hybrids 32,
     * against ElGamal's 256. Signing keys: Ed25519 32, ECDSA P256 64, P384 96,
     * against DSA's 128.</li>
     * <li>A signing key longer than its slot keeps its first 128 bytes in the
     * slot and the rest in the key certificate payload: ECDSA P521 132, four
     * over; RSA-2048 256, 128 over; RSA-3072 384, 256 over; RSA-4096 512, 384
     * over. No encryption type used in an identity exceeds 256, so the
     * encryption key never overflows.</li>
     * </ul>
     * <p>A key certificate is 1 type byte plus 2 length bytes plus a 4-byte
     * payload, so 7 bytes when nothing overflows and 7 plus the overflow when
     * it does. The key block and padding together are always 384 bytes, which
     * makes a destination 387 bytes with a null certificate, 391 with Ed25519
     * or ECDSA P256/P384, 395 with P521, 519 with RSA-2048, 647 with RSA-3072
     * and 775 with RSA-4096.
     * <p>Padding compressed to a single 32-byte block is counted in full here,
     * as {@link #writePaddingBytes} writes it.
     *
     * @return the size in bytes
     * @throws IllegalStateException if keys and cert are not initialized
     * @since 0.9.72+
     */
    public int size() {
        if (_publicKey == null || _signingKey == null || _certificate == null)
            throw new IllegalStateException("Not enough data to size the identity");
        int rv = _publicKey.length() + Math.min(SigningPublicKey.KEYSIZE_BYTES, _signingKey.length());
        byte[] padding = getPadding();
        if (padding != null)
            rv += padding.length;
        return rv + _certificate.size();
    }

    /** <p>Compares this KeysAndCert with another object for equality. */
    @Override
    public boolean equals(Object object) {
        if (object == this) return true;
        if ((object == null) || !(object instanceof KeysAndCert)) return false;
        KeysAndCert ident = (KeysAndCert) object;
        return DataHelper.eq(_signingKey, ident._signingKey) && DataHelper.eq(_publicKey, ident._publicKey) && DataHelper.eq(_certificate, ident._certificate)
                && (Arrays.equals(_padding, ident._padding) ||
                        // failsafe as some code paths may not compress padding
                        ((_paddingBlocks > 1 || ident._paddingBlocks > 1) && Arrays.equals(getPadding(), ident.getPadding())));
    }

    /** <p>The signing key has enough randomness in it to use it by itself for speed. */
    @Override
    public int hashCode() {
        // don't use public key, some app devs thinking of using
        // an all-zeros or leading-zeros public key for destinations
        if (_signingKey == null) {
            return 0;
        }
        return _signingKey.hashCode();
    }

    /** <p>Returns a string representation of this KeysAndCert. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        String cls = getClass().getSimpleName();
        if (cls.equals("RouterIdentity")) {
            cls = "Router";
        }
        buf.append(cls);
        buf.append(" [");
        if (cls.equals("Destination")) {
            // 8 b32 chars carry 40 bits, so encoding only the first 5 hash bytes
            // yields exactly the 8 chars kept here, without encoding all 32
            buf.append(Base32.encode(Arrays.copyOf(getHash().getData(), B32_PREFIX_BYTES)));
        } else {
            // toBase64() caches its result on the Hash, so just avoid the substring copy
            buf.append(getHash().toBase64(), 0, 6);
        }
        buf.append("]");

        if (_log.shouldInfo()) {
            buf.append("\n* Certificate: ").append(_certificate);
            if ((_publicKey != null && _publicKey.getType() != EncType.ELGAMAL_2048) || !cls.equals("Destination")) {
                buf.append("\n* Public Key: ").append(_publicKey); // router identities only
            }
            buf.append("\n* Public Signing Key: ").append(_signingKey);
            if (_padding != null) {
                int len = _padding.length;
                if (_paddingBlocks > 1) {
                    len *= _paddingBlocks;
                }
                buf.append("\n* Padding: ").append(len).append(" bytes");
            }
        }

        return buf.toString();
    }

    /**
     * <p>Throws IllegalStateException if keys and cert are not initialized,
     * as of 0.9.12. Prior to that, returned null.
     *
     * @throws IllegalStateException if keys and cert are not initialized
     */
    @Override
    public Hash calculateHash() {
        return getHash();
    }

    /**
     * <p>Throws IllegalStateException if keys and cert are not initialized,
     * as of 0.9.12. Prior to that, returned null.
     *
     * @return the SHA-256 of the serialized keys and cert, cached after the
     *         first calculation
     * @throws IllegalStateException if keys and cert are not initialized
     */
    public Hash getHash() {
        if (__calculatedHash != null) return __calculatedHash;
        byte[] identBytes;
        try {
            if (_certificate == null) throw new IllegalStateException("KAC hash error");
            ByteArrayStream baos = new ByteArrayStream(size());
            writeBytes(baos);
            identBytes = baos.toByteArray();
        } catch (IOException ioe) {
            throw new IllegalStateException("KAC hash error", ioe);
        } catch (DataFormatException dfe) {
            throw new IllegalStateException("KAC hash error", dfe);
        }
        __calculatedHash = SHA256Generator.getInstance().calculateHash(identBytes);
        return __calculatedHash;
    }
}
