package net.i2p.crypto;

import net.i2p.util.NativeBigInteger;

import java.math.BigInteger;
import java.security.spec.RSAKeyGenParameterSpec;

/**
 * <p>Constants for RSA.
 *
 * @since 0.9.9
 */
final class RSAConstants {

    /**
     * <p>Every key spec and constant below is static, so an instance carries nothing.
     */
    RSAConstants() {}

    /**
     * <p>Build a key generation parameter spec.
     *
     * @param size the key size in bits
     * @param exp the public exponent
     * @return the spec for a key of that size and exponent
     */
    private static RSAKeyGenParameterSpec genSpec(int size, BigInteger exp) {
        return new RSAKeyGenParameterSpec(size, exp);
    }

    /** <p>The Fermat prime 65537, the usual RSA public exponent. */
    private static final BigInteger F4 = new NativeBigInteger(RSAKeyGenParameterSpec.F4);

    /** <p>RSA 1024-bit with F4 exponent. */
    public static final RSAKeyGenParameterSpec F4_1024_SPEC = genSpec(1024, F4);
    /** <p>RSA 2048-bit with F4 exponent. */
    public static final RSAKeyGenParameterSpec F4_2048_SPEC = genSpec(2048, F4);
    /** <p>RSA 3072-bit with F4 exponent. */
    public static final RSAKeyGenParameterSpec F4_3072_SPEC = genSpec(3072, F4);
    /** <p>RSA 4096-bit with F4 exponent. */
    public static final RSAKeyGenParameterSpec F4_4096_SPEC = genSpec(4096, F4);
}
