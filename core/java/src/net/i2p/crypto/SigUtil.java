package net.i2p.crypto;

import net.i2p.crypto.eddsa.EdDSAPrivateKey;
import net.i2p.crypto.eddsa.EdDSAPublicKey;
import net.i2p.crypto.eddsa.spec.EdDSAParameterSpec;
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec;
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.LHMCache;
import net.i2p.util.NativeBigInteger;
import net.i2p.util.SystemVersion;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SignatureException;
import java.security.interfaces.DSAPrivateKey;
import java.security.interfaces.DSAPublicKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.DSAPrivateKeySpec;
import java.security.spec.DSAPublicKeySpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.KeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPrivateKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Map;

/**
 * <p>Comprehensive utility class for I2P signing keys and digital signatures.
 * <p>
 * This class provides essential methods for converting between I2P's native key formats
 * and standard Java cryptographic key representations, as well as utilities for
 * signature encoding/decoding and key validation.
 * <p>Key functionalities include:</p>
 * <ul>
 * <li>Conversion between I2P and Java key formats</li>
 * <li>Support for DSA, ECDSA, EdDSA, and RSA algorithms</li>
 * <li>ASN.1 signature encoding and decoding</li>
 * <li>Key validation and rectification</li>
 * </ul>
 *
 * @since 0.9.9, public since 0.9.12
 */
public final class SigUtil {

    /** <p>How many times more EdDSA than DSA signatures are allowed. */
    private static final int FACTOR = SystemVersion.isAndroid() ? 1 : 4;
    /** <p>Converted EC public keys, by signing key. */
    private static final Map<SigningPublicKey, ECPublicKey> _ECPubkeyCache = new LHMCache<>(FACTOR * 8);
    /** <p>Converted EC private keys, by signing key. */
    private static final Map<SigningPrivateKey, ECPrivateKey> _ECPrivkeyCache = new LHMCache<>(8);
    /** <p>Converted EdDSA public keys, by signing key. */
    private static final Map<SigningPublicKey, EdDSAPublicKey> _EdPubkeyCache = new LHMCache<>(FACTOR * 64);
    /** <p>Converted EdDSA private keys, by signing key. */
    private static final Map<SigningPrivateKey, EdDSAPrivateKey> _EdPrivkeyCache = new LHMCache<>(FACTOR * 4);

    /** <p>Utility class, not intended for instantiation. */
    private SigUtil() {}

    /**
     * <p>Convert an I2P SigningPublicKey to a Java PublicKey, dispatching by algorithm.
     *
     * @param pk non-null
     * @return Java PublicKey (DSA, EC, EdDSA, or RSA)
     * @throws GeneralSecurityException if conversion fails
     */
    public static PublicKey toJavaKey(SigningPublicKey pk) throws GeneralSecurityException {
        switch (pk.getType().getBaseAlgorithm()) {
            case DSA: return toJavaDSAKey(pk);
            case EC: return toJavaECKey(pk);
            case EdDSA: return toJavaEdDSAKey(pk);
            case RSA: return toJavaRSAKey(pk);
            default: throw new InvalidKeyException("Unsupported Key: " + pk);
        }
    }

    /**
     * <p>Convert an I2P SigningPrivateKey to a Java PrivateKey, dispatching by algorithm.
     *
     * @param pk non-null
     * @return Java PrivateKey (DSA, EC, EdDSA, or RSA)
     * @throws GeneralSecurityException if conversion fails
     */
    public static PrivateKey toJavaKey(SigningPrivateKey pk) throws GeneralSecurityException {
        switch (pk.getType().getBaseAlgorithm()) {
            case DSA: return toJavaDSAKey(pk);
            case EC: return toJavaECKey(pk);
            case EdDSA: return toJavaEdDSAKey(pk);
            case RSA: return toJavaRSAKey(pk);
            default: throw new InvalidKeyException("Unsupported Key: " + pk);
        }
    }

    /**
     * <p>Use if SigType is unknown.
     * For efficiency, use fromJavakey(pk, type) if type is known.
     *
     * @param pk JAVA key!
     * @return the I2P signing public key
     * @throws InvalidKeyException on unknown type
     * @since 0.9.18
     */
    public static SigningPublicKey fromJavaKey(PublicKey pk) throws GeneralSecurityException {
        if (pk instanceof DSAPublicKey) {
            return fromJavaKey((DSAPublicKey) pk);
        }
        if (pk instanceof ECPublicKey) {
            ECPublicKey k = (ECPublicKey) pk;
            ECParameterSpec spec = k.getParams();
            SigType type;
            if (ECConstants.equals(spec, ECConstants.P256_SPEC)) type = SigType.ECDSA_SHA256_P256;
            else if (ECConstants.equals(spec, ECConstants.P384_SPEC)) type = SigType.ECDSA_SHA384_P384;
            else if (ECConstants.equals(spec, ECConstants.P521_SPEC)) type = SigType.ECDSA_SHA512_P521;
            else throw new InvalidKeyException("Unknown EC type");
            return fromJavaKey(k, type);
        }
        if (pk instanceof EdDSAPublicKey) {
            return fromJavaKey((EdDSAPublicKey) pk, SigType.EdDSA_SHA512_Ed25519);
        }
        if (pk instanceof RSAPublicKey) {
            RSAPublicKey k = (RSAPublicKey) pk;
            int sz = k.getModulus().bitLength();
            SigType type;
            if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA256_2048.getParams()).getKeysize()) type = SigType.RSA_SHA256_2048;
            else if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA384_3072.getParams()).getKeysize()) type = SigType.RSA_SHA384_3072;
            else if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA512_4096.getParams()).getKeysize()) type = SigType.RSA_SHA512_4096;
            else throw new InvalidKeyException("Unknown RSA type");
            return fromJavaKey(k, type);
        }
        String algo = pk.getAlgorithm();
        if ("EdDSA".equals(algo)) {
            // Java 15+ EdDSA EdECKey class
            // try to convert to our class
            byte[] enc = pk.getEncoded();
            if (enc != null) {
                X509EncodedKeySpec spec = new X509EncodedKeySpec(enc);
                try {
                    EdDSAPublicKey edpk = new EdDSAPublicKey(spec);
                    return fromJavaKey(edpk, SigType.EdDSA_SHA512_Ed25519);
                } catch (GeneralSecurityException gse) { /* ignored */ }
            }
        }
        throw new InvalidKeyException("Unknown type: " + pk.getClass());
    }

    /**
     * <p>Use if SigType is known.
     *
     * @param pk JAVA key!
     * @param type the I2P signature type naming the base algorithm to convert with
     * @return I2P public key
     * @throws GeneralSecurityException if the JAVA key does not match the base
     *                                  algorithm of the type, or the type names an unknown algorithm
     */
    public static SigningPublicKey fromJavaKey(PublicKey pk, SigType type) throws GeneralSecurityException {
        switch (type.getBaseAlgorithm()) {
            case DSA: return fromJavaKey((DSAPublicKey) pk);
            case EC: return fromJavaKey((ECPublicKey) pk, type);
            case EdDSA: return fromJavaKey((EdDSAPublicKey) pk, type);
            case RSA: return fromJavaKey((RSAPublicKey) pk, type);
            default: throw new InvalidKeyException("Unknown type: " + type);
        }
    }

    /**
     * <p>Use if SigType is unknown.
     * For efficiency, use fromJavakey(pk, type) if type is known.
     *
     * @param pk JAVA key!
     * @return the I2P signing private key
     * @throws InvalidKeyException on unknown type
     * @since 0.9.18
     */
    public static SigningPrivateKey fromJavaKey(PrivateKey pk) throws GeneralSecurityException {
        if (pk instanceof DSAPrivateKey) {
            return fromJavaKey((DSAPrivateKey) pk);
        }
        if (pk instanceof ECPrivateKey) {
            ECPrivateKey k = (ECPrivateKey) pk;
            ECParameterSpec spec = k.getParams();
            SigType type;
            if (ECConstants.equals(spec, ECConstants.P256_SPEC)) type = SigType.ECDSA_SHA256_P256;
            else if (ECConstants.equals(spec, ECConstants.P384_SPEC)) type = SigType.ECDSA_SHA384_P384;
            else if (ECConstants.equals(spec, ECConstants.P521_SPEC)) type = SigType.ECDSA_SHA512_P521;
            else {
                // No I2P SigType maps to this curve, so we cannot convert the
                // key. Android's provider was reported to return a spec that
                // is not equal to any of the three curves above
                // (I2P ticket #2296), so this is the path taken there.
                throw new InvalidKeyException("Unknown EC type: " + pk.getClass() + " spec: " + spec.getClass());
            }
            return fromJavaKey(k, type);
        }
        if (pk instanceof EdDSAPrivateKey) {
            return fromJavaKey((EdDSAPrivateKey) pk, SigType.EdDSA_SHA512_Ed25519);
        }
        if (pk instanceof RSAPrivateKey) {
            RSAPrivateKey k = (RSAPrivateKey) pk;
            int sz = k.getModulus().bitLength();
            SigType type;
            if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA256_2048.getParams()).getKeysize()) type = SigType.RSA_SHA256_2048;
            else if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA384_3072.getParams()).getKeysize()) type = SigType.RSA_SHA384_3072;
            else if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA512_4096.getParams()).getKeysize()) type = SigType.RSA_SHA512_4096;
            else throw new InvalidKeyException("Unknown RSA type");
            return fromJavaKey(k, type);
        }
        String algo = pk.getAlgorithm();
        if ("EdDSA".equals(algo)) {
            // Java 15+ EdDSA EdECKey class
            // try to convert to our class
            byte[] enc = pk.getEncoded();
            if (enc != null) {
                PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(enc);
                try {
                    EdDSAPrivateKey edpk = new EdDSAPrivateKey(spec);
                    return fromJavaKey(edpk, SigType.EdDSA_SHA512_Ed25519);
                } catch (GeneralSecurityException gse) { /* ignored */ }
            }
        }
        throw new InvalidKeyException("Unknown type: " + pk.getClass());
    }

    /**
     * <p>Use if SigType is known.
     *
     * @param pk JAVA key!
     * @param type the I2P signature type naming the base algorithm to convert with
     * @return I2P private key
     * @throws GeneralSecurityException if the JAVA key does not match the base
     *                                  algorithm of the type, or the type names an unknown algorithm
     */
    public static SigningPrivateKey fromJavaKey(PrivateKey pk, SigType type) throws GeneralSecurityException {
        switch (type.getBaseAlgorithm()) {
            case DSA: return fromJavaKey((DSAPrivateKey) pk);
            case EC: return fromJavaKey((ECPrivateKey) pk, type);
            case EdDSA: return fromJavaKey((EdDSAPrivateKey) pk, type);
            case RSA: return fromJavaKey((RSAPrivateKey) pk, type);
            default: throw new InvalidKeyException("Unknown type: " + type);
        }
    }

    /**
     * <p>Convert an I2P EC public key to a Java ECPublicKey, with caching.
     *
     * @param pk non-null
     * @return Java ECPublicKey
     * @throws GeneralSecurityException if conversion fails
     */
    public static ECPublicKey toJavaECKey(SigningPublicKey pk) throws GeneralSecurityException {
        synchronized (_ECPubkeyCache) {
            ECPublicKey rv = _ECPubkeyCache.get(pk);
            if (rv != null) return rv;
            rv = cvtToJavaECKey(pk);
            _ECPubkeyCache.put(pk, rv);
            return rv;
        }
    }

    /**
     * <p>Convert an I2P EC private key to a Java ECPrivateKey, with caching.
     *
     * @param pk non-null
     * @return Java ECPrivateKey
     * @throws GeneralSecurityException if conversion fails
     */
    public static ECPrivateKey toJavaECKey(SigningPrivateKey pk) throws GeneralSecurityException {
        synchronized (_ECPrivkeyCache) {
            ECPrivateKey rv = _ECPrivkeyCache.get(pk);
            if (rv != null) return rv;
            rv = cvtToJavaECKey(pk);
            _ECPrivkeyCache.put(pk, rv);
            return rv;
        }
    }

    /**
     * <p>Convert an I2P EC public key to a Java ECPublicKey without caching.
     * Splits the key data into affine x and y coordinates.
     *
     * @param pk non-null
     * @return Java ECPublicKey
     * @throws GeneralSecurityException if conversion fails
     */
    private static ECPublicKey cvtToJavaECKey(SigningPublicKey pk) throws GeneralSecurityException {
        SigType type = pk.getType();
        BigInteger[] xy = split(pk.getData());
        ECPoint w = new ECPoint(xy[0], xy[1]);
        // see ECConstants re: casting
        ECPublicKeySpec ks = new ECPublicKeySpec(w, (ECParameterSpec) type.getParams());
        KeyFactory kf = KeyFactory.getInstance("EC");
        return (ECPublicKey) kf.generatePublic(ks);
    }

    /**
     * <p>Convert an I2P EC private key to a Java ECPrivateKey without caching.
     * Extracts the scalar s from the key data.
     *
     * @param pk non-null
     * @return Java ECPrivateKey
     * @throws GeneralSecurityException if conversion fails
     */
    private static ECPrivateKey cvtToJavaECKey(SigningPrivateKey pk) throws GeneralSecurityException {
        SigType type = pk.getType();
        byte[] b = pk.getData();
        BigInteger s = new BigInteger(1, b);
        // see ECConstants re: casting
        ECPrivateKeySpec ks = new ECPrivateKeySpec(s, (ECParameterSpec) type.getParams());
        KeyFactory kf = KeyFactory.getInstance("EC");
        return (ECPrivateKey) kf.generatePrivate(ks);
    }

    /**
     * <p>Convert a Java ECPublicKey to an I2P SigningPublicKey of the given type.
     *
     * @param pk non-null
     * @param type the I2P signature type
     * @return I2P public key
     * @throws GeneralSecurityException if conversion fails
     */
    public static SigningPublicKey fromJavaKey(ECPublicKey pk, SigType type) throws GeneralSecurityException {
        ECPoint w = pk.getW();
        BigInteger x = w.getAffineX();
        BigInteger y = w.getAffineY();
        int len = type.getPubkeyLen();
        byte[] b = combine(x, y, len);
        return new SigningPublicKey(type, b);
    }

    /**
     * <p>Convert a Java ECPrivateKey to an I2P SigningPrivateKey of the given type.
     *
     * @param pk non-null
     * @param type the I2P signature type
     * @return I2P private key
     * @throws GeneralSecurityException if conversion fails
     */
    public static SigningPrivateKey fromJavaKey(ECPrivateKey pk, SigType type) throws GeneralSecurityException {
        BigInteger s = pk.getS();
        int len = type.getPrivkeyLen();
        byte[] bs = rectify(s, len);
        return new SigningPrivateKey(type, bs);
    }

    /**
     * <p>Convert an I2P EdDSA public key to a Java EdDSAPublicKey, with caching.
     *
     * @param pk non-null
     * @return Java EdDSAPublicKey
     * @throws GeneralSecurityException if the I2P key bytes cannot be converted
     *                                  to a Java EdDSA key
     * @since 0.9.15
     */
    public static EdDSAPublicKey toJavaEdDSAKey(SigningPublicKey pk) throws GeneralSecurityException {
        synchronized (_EdPubkeyCache) {
            EdDSAPublicKey rv = _EdPubkeyCache.get(pk);
            if (rv != null) return rv;
            rv = cvtToJavaEdDSAKey(pk);
            _EdPubkeyCache.put(pk, rv);
            return rv;
        }
    }

    /**
     * <p>Convert an I2P EdDSA private key to a Java EdDSAPrivateKey, with caching.
     *
     * @param pk non-null
     * @return Java EdDSAPrivateKey
     * @throws GeneralSecurityException if the I2P key bytes cannot be converted
     *                                  to a Java EdDSA key
     * @since 0.9.15
     */
    public static EdDSAPrivateKey toJavaEdDSAKey(SigningPrivateKey pk) throws GeneralSecurityException {
        synchronized (_EdPrivkeyCache) {
            EdDSAPrivateKey rv = _EdPrivkeyCache.get(pk);
            if (rv != null) return rv;
            rv = cvtToJavaEdDSAKey(pk);
            _EdPrivkeyCache.put(pk, rv);
            return rv;
        }
    }

    /**
     * <p>Convert an I2P EdDSA public key to a Java EdDSAPublicKey without caching.
     *
     * @param pk non-null
     * @return Java EdDSAPublicKey
     * @throws GeneralSecurityException as InvalidKeyException if the key bytes do not
     *                                  form a valid key for the type
     * @since 0.9.15
     */
    private static EdDSAPublicKey cvtToJavaEdDSAKey(SigningPublicKey pk) throws GeneralSecurityException {
        try {
            return new EdDSAPublicKey(new EdDSAPublicKeySpec(pk.getData(), (EdDSAParameterSpec) pk.getType().getParams()));
        } catch (IllegalArgumentException iae) {
            throw new InvalidKeyException(iae);
        }
    }

    /**
     * <p>Convert an I2P EdDSA or RedDSA private key to a Java EdDSAPrivateKey without caching.
     *
     * @param pk non-null
     * @return Java EdDSAPrivateKey
     * @throws GeneralSecurityException as InvalidKeyException if the type is neither
     *                                  EdDSA nor RedDSA, or the key bytes are invalid
     * @since 0.9.15
     */
    private static EdDSAPrivateKey cvtToJavaEdDSAKey(SigningPrivateKey pk) throws GeneralSecurityException {
        try {
            EdDSAParameterSpec paramspec = (EdDSAParameterSpec) pk.getType().getParams();
            EdDSAPrivateKeySpec pkspec;
            SigType type = pk.getType();
            if (type == SigType.EdDSA_SHA512_Ed25519 || type == SigType.EdDSA_SHA512_Ed25519ph) pkspec = new EdDSAPrivateKeySpec(pk.getData(), paramspec);
            else if (type == SigType.RedDSA_SHA512_Ed25519) pkspec = new EdDSAPrivateKeySpec(pk.getData(), null, paramspec);
            else throw new InvalidKeyException();
            return new EdDSAPrivateKey(pkspec);
        } catch (IllegalArgumentException iae) {
            throw new InvalidKeyException(iae);
        }
    }

    /**
     * <p>Convert a Java EdDSAPublicKey to an I2P SigningPublicKey.
     *
     * @param pk non-null
     * @param type the I2P signature type
     * @return I2P public key
     * @since 0.9.15
     */
    public static SigningPublicKey fromJavaKey(EdDSAPublicKey pk, SigType type) {
        return new SigningPublicKey(type, pk.getAbyte());
    }

    /**
     * <p>Convert a Java EdDSAPrivateKey to an I2P SigningPrivateKey.
     * Handles EdDSA (seed-based) and RedDSA (private scalar) key types.
     *
     * @param pk non-null
     * @param type the I2P signature type
     * @return I2P private key
     * @throws GeneralSecurityException if the key type names neither an EdDSA
     *                                  seed nor a RedDSA private scalar
     * @since 0.9.15
     */
    public static SigningPrivateKey fromJavaKey(EdDSAPrivateKey pk, SigType type) throws GeneralSecurityException {
        byte[] data;
        if (type == SigType.EdDSA_SHA512_Ed25519 || type == SigType.EdDSA_SHA512_Ed25519ph) data = pk.getSeed();
        else if (type == SigType.RedDSA_SHA512_Ed25519) data = pk.geta();
        else throw new InvalidKeyException();
        return new SigningPrivateKey(type, data);
    }

    /**
     * <p>Convert an I2P DSA public key to a Java DSAPublicKey.
     *
     * @param pk non-null
     * @return Java DSAPublicKey
     * @throws GeneralSecurityException if conversion fails
     */
    public static DSAPublicKey toJavaDSAKey(SigningPublicKey pk) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance("DSA");
        // y p q g
        KeySpec ks = new DSAPublicKeySpec(new NativeBigInteger(1, pk.getData()), CryptoConstants.dsap, CryptoConstants.dsaq, CryptoConstants.dsag);
        return (DSAPublicKey) kf.generatePublic(ks);
    }

    /**
     * <p>Convert an I2P DSA private key to a Java DSAPrivateKey.
     *
     * @param pk non-null
     * @return Java DSAPrivateKey
     * @throws GeneralSecurityException if conversion fails
     */
    public static DSAPrivateKey toJavaDSAKey(SigningPrivateKey pk) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance("DSA");
        // x p q g
        KeySpec ks = new DSAPrivateKeySpec( new BigInteger(1, pk.getData()),
                        // see cvtToJavaECKey
                        // KeySpec ks = new DSAPrivateKeySpec(new NativeBigInteger(1, pk.getData()),
                        CryptoConstants.dsap,
                        CryptoConstants.dsaq,
                        CryptoConstants.dsag);
        return (DSAPrivateKey) kf.generatePrivate(ks);
    }

    /**
     * <p>Convert a Java DSAPublicKey to an I2P DSA public key.
     *
     * @param pk non-null
     * @return I2P DSA public key
     * @throws GeneralSecurityException if conversion fails
     */
    public static SigningPublicKey fromJavaKey(DSAPublicKey pk) throws GeneralSecurityException {
        BigInteger y = pk.getY();
        SigType type = SigType.DSA_SHA1;
        int len = type.getPubkeyLen();
        byte[] by = rectify(y, len);
        return new SigningPublicKey(type, by);
    }

    /**
     * <p>Convert a Java DSAPrivateKey to an I2P DSA private key.
     *
     * @param pk non-null
     * @return I2P DSA private key
     * @throws GeneralSecurityException if conversion fails
     */
    public static SigningPrivateKey fromJavaKey(DSAPrivateKey pk) throws GeneralSecurityException {
        BigInteger x = pk.getX();
        SigType type = SigType.DSA_SHA1;
        int len = type.getPrivkeyLen();
        byte[] bx = rectify(x, len);
        return new SigningPrivateKey(type, bx);
    }

    /**
     * <p>Prefer toJavaKey(SigningPublicKey) for type-generic conversion.
     *
     * @param pk non-null
     * @return Java RSA public key
     * @throws GeneralSecurityException if conversion fails
     */
    public static RSAPublicKey toJavaRSAKey(SigningPublicKey pk) throws GeneralSecurityException {
        SigType type = pk.getType();
        KeyFactory kf = KeyFactory.getInstance("RSA");
        BigInteger n = new NativeBigInteger(1, pk.getData());
        BigInteger e = ((RSAKeyGenParameterSpec) type.getParams()).getPublicExponent();
        // modulus exponent
        KeySpec ks = new RSAPublicKeySpec(n, e);
        return (RSAPublicKey) kf.generatePublic(ks);
    }

    /**
     * <p>Convert an I2P RSA private key to a Java RSAPrivateKey.
     * As of 0.9.31, if pk is a RSASigningPrivateCrtKey, returns a RSAPrivateCrtKey.
     *
     * @param pk non-null
     * @return Java RSAPrivateKey
     * @throws GeneralSecurityException if conversion fails
     */
    public static RSAPrivateKey toJavaRSAKey(SigningPrivateKey pk) throws GeneralSecurityException {
        if (pk instanceof RSASigningPrivateCrtKey) return ((RSASigningPrivateCrtKey) pk).toJavaKey();
        KeyFactory kf = KeyFactory.getInstance("RSA");
        // private key is modulus (pubkey) + exponent
        BigInteger[] nd = split(pk.getData());
        // modulus exponent
        KeySpec ks = new RSAPrivateKeySpec(nd[0], nd[1]);
        return (RSAPrivateKey) kf.generatePrivate(ks);
    }

    /**
     * <p>Convert a Java RSAPublicKey to an I2P RSA public key of the given type.
     *
     * @param pk non-null
     * @param type the I2P signature type
     * @return I2P RSA public key
     * @throws GeneralSecurityException if conversion fails
     */
    public static SigningPublicKey fromJavaKey(RSAPublicKey pk, SigType type) throws GeneralSecurityException {
        BigInteger n = pk.getModulus();
        int len = type.getPubkeyLen();
        byte[] bn = rectify(n, len);
        return new SigningPublicKey(type, bn);
    }

    /**
     * <p>Convert a Java RSAPrivateKey to an I2P RSA private key of the given type.
     * As of 0.9.31, if pk is a RSAPrivateCrtKey, returns a RSASigningPrivateCrtKey.
     *
     * @param pk non-null
     * @param type the I2P signature type
     * @return I2P RSA private key
     * @throws GeneralSecurityException if conversion fails
     */
    public static SigningPrivateKey fromJavaKey(RSAPrivateKey pk, SigType type) throws GeneralSecurityException {
        // private key is modulus (pubkey) + exponent
        BigInteger n = pk.getModulus();
        BigInteger d = pk.getPrivateExponent();
        byte[] b = combine(n, d, type.getPrivkeyLen());
        if (pk instanceof RSAPrivateCrtKey) return RSASigningPrivateCrtKey.fromJavaKey((RSAPrivateCrtKey) pk);
        return new SigningPrivateKey(type, b);
    }

    /**
     * <p>Convert an I2P Signature to a Java ASN.1 signature byte array.
     * RSA and EdDSA signatures are passed through unchanged.
     *
     * @param sig non-null
     * @return ASN.1 DER-encoded signature bytes (or raw for RSA/EdDSA)
     */
    public static byte[] toJavaSig(Signature sig) {
        // RSA and EdDSA sigs are not ASN encoded
        if (sig.getType().getBaseAlgorithm() == SigAlgo.RSA || sig.getType().getBaseAlgorithm() == SigAlgo.EdDSA) return sig.getData();
        return sigBytesToASN1(sig.getData());
    }

    /**
     * <p>Convert a Java ASN.1 signature byte array to an I2P Signature.
     * RSA and EdDSA signatures are passed through unchanged.
     *
     * @param asn ASN.1 DER-encoded signature bytes (or raw for RSA/EdDSA)
     * @param type the I2P signature type
     * @return an I2P Signature with the given type
     * @throws SignatureException if ASN.1 decoding fails
     */
    public static Signature fromJavaSig(byte[] asn, SigType type) throws SignatureException {
        // RSA and EdDSA sigs are not ASN encoded
        if (type.getBaseAlgorithm() == SigAlgo.RSA || type.getBaseAlgorithm() == SigAlgo.EdDSA) return new Signature(type, asn);
        return new Signature(type, aSN1ToSigBytes(asn, type.getSigLen()));
    }

    /**
     * <p>Import a Java X.509-encoded public key from a file.
     *
     * @param file non-null, containing X.509 encoded key data
     * @param type the I2P signature type
     * @return Java PublicKey
     * @throws GeneralSecurityException if key conversion fails
     * @throws IOException if file reading fails
     */
    public static PublicKey importJavaPublicKey(File file, SigType type) throws GeneralSecurityException, IOException {
        byte[] data = getData(file);
        KeySpec ks = new X509EncodedKeySpec(data);
        String algo = type.getBaseAlgorithm().getName();
        KeyFactory kf = KeyFactory.getInstance(algo);
        return kf.generatePublic(ks);
    }

    /**
     * <p>Import a Java PKCS8-encoded private key from a file.
     *
     * @param file non-null, containing PKCS8 encoded key data
     * @param type the I2P signature type
     * @return Java PrivateKey
     * @throws GeneralSecurityException if key conversion fails
     * @throws IOException if file reading fails
     */
    public static PrivateKey importJavaPrivateKey(File file, SigType type) throws GeneralSecurityException, IOException {
        byte[] data = getData(file);
        KeySpec ks = new PKCS8EncodedKeySpec(data);
        String algo = type.getBaseAlgorithm().getName();
        KeyFactory kf = KeyFactory.getInstance(algo);
        return kf.generatePrivate(ks);
    }

    /**
     * <p>Read the whole file, capped at 16 KB.
     *
     * @param file the file to read
     * @return the bytes read, never more than 16 KB
     * @throws IOException if the file cannot be read, or holds more than 16 KB
     */
    private static byte[] getData(File file) throws IOException {
        byte[] buf = new byte[1024];
        InputStream in = null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        try {
            in = new FileInputStream(file);
            int read = 0;
            int tot = 0;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
                tot += read;
                if (tot > 16 * 1024) throw new IOException("too big");
            }
            return out.toByteArray();
        } finally {
            if (in != null) try {
                    in.close();
                } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Split a byte array into two BigIntegers.
     *
     * @param b length must be even
     * @return array of two BigIntegers
     * @since 0.9.9
     */
    private static NativeBigInteger[] split(byte[] b) {
        if ((b.length & 0x01) != 0) throw new IllegalArgumentException("length must be even");
        int sublen = b.length / 2;
        byte[] bx = new byte[sublen];
        byte[] by = new byte[sublen];
        System.arraycopy(b, 0, bx, 0, sublen);
        System.arraycopy(b, sublen, by, 0, sublen);
        NativeBigInteger x = new NativeBigInteger(1, bx);
        NativeBigInteger y = new NativeBigInteger(1, by);
        return new NativeBigInteger[] {x, y};
    }

    /**
     * <p>Combine two BigIntegers of nominal length = len / 2.
     *
     * @param x non-negative first value
     * @param y non-negative second value
     * @param len total output length (must be even)
     * @return array of exactly len bytes
     * @throws InvalidKeyException if length is odd or either value is too large
     * @since 0.9.9, package private since 0.9.31
     */
    static byte[] combine(BigInteger x, BigInteger y, int len) throws InvalidKeyException {
        if ((len & 0x01) != 0) throw new InvalidKeyException("length must be even");
        int sublen = len / 2;
        byte[] b = new byte[len];
        byte[] bx = rectify(x, sublen);
        byte[] by = rectify(y, sublen);
        System.arraycopy(bx, 0, b, 0, sublen);
        System.arraycopy(by, 0, b, sublen, sublen);
        return b;
    }

    /**
     * <p>Convert a BigInteger to a fixed-length byte array, trimming or zero-padding as needed.
     *
     * @param bi non-negative
     * @param len desired output length
     * @return array of exactly len bytes
     * @throws InvalidKeyException if the value is negative or too large to fit
     */
    public static byte[] rectify(BigInteger bi, int len) throws InvalidKeyException {
        byte[] b = bi.toByteArray();
        if (b.length == len) {
            // just right
            return b;
        }
        if (b.length > len + 1) throw new InvalidKeyException("key too big (" + b.length + ") max is " + (len + 1));
        byte[] rv = new byte[len];
        if (b.length == 0) return rv;
        if ((b[0] & 0x80) != 0) throw new InvalidKeyException("negative");
        if (b.length > len) {
            // leading 0 byte
            if (b[0] != 0) throw new InvalidKeyException("key too big (" + b.length + ") max is " + len);
            System.arraycopy(b, 1, rv, 0, len);
        } else {
            // smaller
            System.arraycopy(b, 0, rv, len - b.length, b.length);
        }
        return rv;
    }

    /**
     * <p>Encode raw signature bytes (r || s) into ASN.1 DER SEQUENCE format.
     * <p>
     * See <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/security/standard-names.html">Standard Algorithm Names</a>
     * <p>
     * Convert to BigInteger and back so we have the minimum length representation, as required.
     * r and s are always non-negative.
     * <p>
     * Only supports sigs up to about 252 bytes. See code to fix BER encoding for this before you
     * add a SigType with bigger signatures.
     *
     * @param sig raw r||s bytes, length must be even
     * @return ASN.1 DER-encoded SEQUENCE { r INTEGER, s INTEGER }
     * @throws IllegalArgumentException if length is odd or encoded size exceeds limits
     * @since 0.8.7, moved to SigUtil in 0.9.9
     */
    private static byte[] sigBytesToASN1(byte[] sig) {
        BigInteger[] rs = split(sig);
        return sigBytesToASN1(rs[0], rs[1]);
    }

    /**
     * <p>Encode two {@link BigInteger} values ({@code r}, {@code s}) into an ASN.1 DER
     * {@code SEQUENCE} of two {@code INTEGER} values. {@code r} and {@code s} are
     * always non-negative.
     * <p>
     * Only supports sigs up to about 65530 bytes. See code to fix BER encoding for this before you
     * add a SigType with bigger signatures.
     * <p>
     * The output is an ASN.1 DER SEQUENCE of two INTEGER values, {@code r} and {@code s}, in that order,
     * as {@code SEQUENCE ::= { r INTEGER, s INTEGER }}:
     * <table class="doc-table">
     * <caption>The DER encoding, in byte order</caption>
     * <thead><tr><th>Bytes</th><th>Holds</th></tr></thead>
     * <tbody>
     * <tr><td>0</td><td><code>0x30</code>, the tag for a SEQUENCE</td></tr>
     * <tr><td>1-3</td><td>length of the SEQUENCE contents: one byte when it is under 128,
     * otherwise <code>0x81</code> and one byte up to 255, or <code>0x82</code> and two
     * bytes up to 65535</td></tr>
     * <tr><td>next</td><td><code>0x02</code>, the tag for an INTEGER, then the length of
     * {@code r} in the same form, then {@code r}</td></tr>
     * <tr><td>next</td><td><code>0x02</code>, the tag for an INTEGER, then the length of
     * {@code s} in the same form, then {@code s}</td></tr>
     * </tbody>
     * </table>
     * <p>
     * Each value is written as signed twos complement, so a value whose high bit is set
     * carries a leading zero byte to keep it positive.
     *
     * @param r non-negative
     * @param s non-negative
     * @return ASN.1 DER-encoded SEQUENCE { r INTEGER, s INTEGER }
     * @throws IllegalArgumentException if too big
     * @see <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/security/standard-names.html">Java Cryptography Architecture Standard Algorithm Name Documentation</a>
     * @see <a href="https://en.wikipedia.org/wiki/Abstract_Syntax_Notation_One">Abstract Syntax Notation One</a>
     * @since 0.9.25, split out from sigBytesToASN1(byte[])
     */
    public static byte[] sigBytesToASN1(BigInteger r, BigInteger s) {
        int extra = 4;
        byte[] rb = r.toByteArray();
        if (rb.length > 127) {
            extra++;
            if (rb.length > 255) extra++;
        }
        byte[] sb = s.toByteArray();
        if (sb.length > 127) {
            extra++;
            if (sb.length > 255) extra++;
        }
        int seqlen = rb.length + sb.length + extra;
        int totlen = seqlen + 2;
        if (seqlen > 127) {
            totlen++;
            if (seqlen > 255) totlen++;
        }
        byte[] rv = new byte[totlen];
        int idx = 0;

        rv[idx++] = 0x30;
        idx = intToASN1(rv, idx, seqlen);

        rv[idx++] = 0x02;
        idx = intToASN1(rv, idx, rb.length);
        System.arraycopy(rb, 0, rv, idx, rb.length);
        idx += rb.length;

        rv[idx++] = 0x02;
        idx = intToASN1(rv, idx, sb.length);
        System.arraycopy(sb, 0, rv, idx, sb.length);

        return rv;
    }

    /**
     * <p>Output an length or integer value in ASN.1
     * Does NOT output the tag e.g. 0x02 / 0x30.
     *
     * @param d the destination buffer to write the ASN.1 form into
     * @param idx the offset in d to start writing at, advanced past what is written
     * @param val 0-65535
     * @return the new index
     * @since 0.9.25
     */
    public static int intToASN1(byte[] d, int idx, int val) {
        if (val < 0 || val > 65535) throw new IllegalArgumentException("fixme length " + val);
        if (val > 127) {
            if (val > 255) {
                d[idx++] = (byte) 0x82;
                d[idx++] = (byte) (val >> 8);
            } else {
                d[idx++] = (byte) 0x81;
            }
        }
        d[idx++] = (byte) val;
        return idx;
    }

    /**
     * <p>Decode a DER-encoded signature into the fixed-width r then s bytes I2P signs.
     * Only supports sigs up to about 65530 bytes. See code to fix BER encoding for bigger than that.
     *
     * @param asn the DER-encoded signature to decode
     * @param len must be even, twice the nominal length of each BigInteger
     * @return a byte array of len bytes; call {@link #split(byte[])} on the result to
     *         get the two BigIntegers
     * @throws SignatureException if the input is not an ASN.1 sequence of two integers
     * @since 0.8.7, moved to SigUtil in 0.9.9
     */
    private static byte[] aSN1ToSigBytes(byte[] asn, int len) throws SignatureException {
        if (asn[0] != 0x30) throw new SignatureException("asn[0] = " + (asn[0] & 0xff));
        // handles total len > 127
        int idx = 2;
        if ((asn[1] & 0x80) != 0) idx += asn[1] & 0x7f;
        if (asn[idx] != 0x02) throw new SignatureException("asn[2] = " + (asn[idx] & 0xff));
        byte[] rv = new byte[len];
        int sublen = len / 2;
        int rlen = asn[++idx];
        if ((rlen & 0x80) != 0) {
            if ((rlen & 0xff) == 0x81) {
                rlen = asn[++idx] & 0xff;
            } else if ((rlen & 0xff) == 0x82) {
                rlen = asn[++idx] & 0xff;
                rlen <<= 8;
                rlen |= asn[++idx] & 0xff;
            } else {
                throw new SignatureException("FIXME R length > 65535");
            }
        }
        if ((asn[++idx] & 0x80) != 0) throw new SignatureException("R is negative");
        if (rlen > sublen + 1) throw new SignatureException("R too big " + rlen);
        if (rlen == sublen + 1) System.arraycopy(asn, idx + 1, rv, 0, sublen);
        else System.arraycopy(asn, idx, rv, sublen - rlen, rlen);
        idx += rlen;

        if (asn[idx] != 0x02) throw new SignatureException("asn[s] = " + (asn[idx] & 0xff));
        int slen = asn[++idx];
        if ((slen & 0x80) != 0) {
            if ((slen & 0xff) == 0x81) {
                slen = asn[++idx] & 0xff;
            } else if ((slen & 0xff) == 0x82) {
                slen = asn[++idx] & 0xff;
                slen <<= 8;
                slen |= asn[++idx] & 0xff;
            } else {
                throw new SignatureException("FIXME S length > 65535");
            }
        }
        if ((asn[++idx] & 0x80) != 0) throw new SignatureException("S is negative");
        if (slen > sublen + 1) throw new SignatureException("S too big " + slen);
        if (slen == sublen + 1) System.arraycopy(asn, idx + 1, rv, sublen, sublen);
        else System.arraycopy(asn, idx, rv, len - slen, slen);
        return rv;
    }

    /**
     * <p>See above.
     * Only supports sigs up to about 65530 bytes. See code to fix BER encoding for bigger than that.
     *
     * @param asn the ASN.1 encoded signature or public key to decode
     * @param len the nominal length of each BigInteger the encoding holds
     * @return the R and S integers, each of {@code len} bytes
     * @throws SignatureException if the encoding does not hold the two integers
     *                            of the expected length
     * @since 0.9.25
     */
    public static NativeBigInteger[] aSN1ToBigInteger(byte[] asn, int len) throws SignatureException {
        byte[] sig = aSN1ToSigBytes(asn, len * 2);
        return split(sig);
    }

    /**
     * <p>Clear all cached Java key conversions.
     * Should be called when key types or configurations change.
     */
    public static void clearCaches() {
        synchronized (_ECPubkeyCache) {
            _ECPubkeyCache.clear();
        }
        synchronized (_ECPrivkeyCache) {
            _ECPrivkeyCache.clear();
        }
        synchronized (_EdPubkeyCache) {
            _EdPubkeyCache.clear();
        }
        synchronized (_EdPrivkeyCache) {
            _EdPrivkeyCache.clear();
        }
    }
}
