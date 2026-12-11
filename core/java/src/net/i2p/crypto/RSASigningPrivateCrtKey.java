package net.i2p.crypto;

/*
 * free (adj.): unencumbered; not under the control of others
 * No warranty of any kind, either expressed or implied.
 */

import net.i2p.data.SigningPrivateKey;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAKeyGenParameterSpec;

/**
 * <p>A SigningPrivateKey that retains the Chinese Remainder Theorem
 * parameters, so it can be converted back to a Java CRT key.
 * <p>
 * By preserving the CRT parameters across a Java to I2P to Java
 * conversion, we speed up signing by about 3.3x, and
 * the parameters are correctly serialized in PEM format
 * when stored to a keystore.
 * <p>
 * The CRT parameters are NOT retained when this object is
 * serialized via getData().
 *
 * @since 0.9.31
 */
final class RSASigningPrivateCrtKey extends SigningPrivateKey {

    /** <p>The Java CRT key the signature is made with. */
    private final RSAPrivateCrtKey _crt;

    /**
     * <p>Java private CRT key.
     * @param pk the Java private CRT key
     * @return the I2P signing private key
     * @throws IllegalArgumentException if data is not correct length
     * @throws GeneralSecurityException if the modulus bit length matches none of the
     *                                  known RSA key sizes
     */
    public static RSASigningPrivateCrtKey fromJavaKey(RSAPrivateCrtKey pk) throws GeneralSecurityException {
        int sz = pk.getModulus().bitLength();
        SigType type;
        if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA256_2048.getParams()).getKeysize()) type = SigType.RSA_SHA256_2048;
        else if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA384_3072.getParams()).getKeysize()) type = SigType.RSA_SHA384_3072;
        else if (sz <= ((RSAKeyGenParameterSpec) SigType.RSA_SHA512_4096.getParams()).getKeysize()) type = SigType.RSA_SHA512_4096;
        else throw new GeneralSecurityException("Unknown RSA type");
        // private key is modulus (pubkey) + exponent
        BigInteger n = pk.getModulus();
        BigInteger d = pk.getPrivateExponent();
        byte[] b = SigUtil.combine(n, d, type.getPrivkeyLen());
        return new RSASigningPrivateCrtKey(pk, type, b);
    }

    /**
     * <p>Wraps a Java CRT key together with its encoded form.
     *
     * @param pk the Java private key
     * @param type the signature type
     * @param data the encoded key
     */
    private RSASigningPrivateCrtKey(RSAPrivateCrtKey pk, SigType type, byte[] data) {
        super(type, data);
        _crt = pk;
    }

    /**
     * <p>The Java key wrapped by this object.
     * @return the underlying CRT key, never null
     */
    public RSAPrivateCrtKey toJavaKey() {
        return _crt;
    }
}
