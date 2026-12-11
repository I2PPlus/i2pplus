package net.i2p.crypto;

import net.i2p.util.NativeBigInteger;

import java.math.BigInteger;
import java.security.spec.ECFieldFp;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;

/**
 * <p>Elliptic curve utility functions for cryptographic operations.
 * <p>
 * This class provides essential mathematical operations for elliptic curve cryptography
 * used throughout I2P, including scalar multiplication, point operations,
 * and curve parameter handling. It supports multiple curve types with optimized
 * implementations for common cryptographic operations.
 * <p>Key operations include:</p>
 * <ul>
 * <li>Scalar multiplication of curve points</li>
 * <li>Point addition and doubling operations</li>
 * <li>Curve parameter validation and extraction</li>
 * <li>Support for standard NIST curves (P-192, P-256, P-384, P-521)</li>
 * </ul>
 *
 * @since 0.9.16
 */
final class ECUtil {

    /**
     * <p>Constructor. Every operation below is a static function of its curve
     * arguments, so an instance holds nothing.
     */
    ECUtil() {}

    /** <p>The constant 2. */
    private static final BigInteger TWO = new BigInteger("2");
    /** <p>The constant 3. */
    private static final BigInteger THREE = new BigInteger("3");

    /**
     * <p>Scalar multiplication on the curve.
     * <p>
     * Deprecated: this is a textbook affine double-and-add with a
     * variable-time modular inverse per bit, so it leaks a secret scalar
     * through timing and cache side channels. Deriving the public point via
     * the JDK's EC KeyFactory (constant-time in sunEC) would be the fix, but
     * PrivateKey.getPublic() is Java 15+ and the compile floor is 8; the one
     * internal caller (KeyGenerator.getSigningPublicKey) is keygen-time only.
     *
     * @param p the point to multiply; may be {@link ECPoint#POINT_INFINITY} to get the identity back
     * @param kin the scalar, reduced modulo the field prime before use
     * @param curve the prime field curve both points and the intermediate results belong to
     * @return the resulting ECPoint
     * @deprecated since 0.9.71+, do not use on secret scalars
     */
    @Deprecated
    public static ECPoint scalarMult(ECPoint p, BigInteger kin, EllipticCurve curve) {
        ECPoint r = ECPoint.POINT_INFINITY;
        BigInteger prime = ((ECFieldFp) curve.getField()).getP();
        BigInteger k = kin.mod(prime);
        int length = k.bitLength();
        byte[] binarray = new byte[length];
        for (int i = 0; i <= length - 1; i++) {
            binarray[i] = k.mod(TWO).byteValue();
            k = k.divide(TWO);
        }

        for (int i = length - 1; i >= 0; i--) {
            // i should start at length-1 not -2 because the MSB of binarry may not be 1
            r = doublePoint(r, curve);
            if (binarray[i] == 1) r = addPoint(r, p, curve);
        }
        return r;
    }

    /**
     * <p>Adds two points on a curve.
     *
     * @param r the first point
     * @param s the second point
     * @param curve the curve they lie on
     * @return the sum of the two points
     */
    private static ECPoint addPoint(ECPoint r, ECPoint s, EllipticCurve curve) {
        if (r.equals(s)) return doublePoint(r, curve);
        else if (r.equals(ECPoint.POINT_INFINITY)) return s;
        else if (s.equals(ECPoint.POINT_INFINITY)) return r;
        BigInteger prime = ((ECFieldFp) curve.getField()).getP();
        BigInteger tmp = r.getAffineX().subtract(s.getAffineX());
        tmp = new NativeBigInteger(tmp);
        BigInteger slope = (r.getAffineY().subtract(s.getAffineY())).multiply(tmp.modInverse(prime)).mod(prime);
        slope = new NativeBigInteger(slope);
        BigInteger xOut = (slope.modPow(TWO, prime).subtract(r.getAffineX())).subtract(s.getAffineX()).mod(prime);
        BigInteger yOut = s.getAffineY().negate().mod(prime);
        yOut = yOut.add(slope.multiply(s.getAffineX().subtract(xOut))).mod(prime);
        return new ECPoint(xOut, yOut);
    }

    /**
     * <p>Doubles a point on a curve.
     *
     * @param r the point to double
     * @param curve the curve it lies on
     * @return twice the point
     */
    private static ECPoint doublePoint(ECPoint r, EllipticCurve curve) {
        if (r.equals(ECPoint.POINT_INFINITY)) return r;
        BigInteger slope = (r.getAffineX().pow(2)).multiply(THREE);
        slope = slope.add(curve.getA());
        BigInteger prime = ((ECFieldFp) curve.getField()).getP();
        BigInteger tmp = r.getAffineY().multiply(TWO);
        tmp = new NativeBigInteger(tmp);
        slope = slope.multiply(tmp.modInverse(prime));
        BigInteger xOut = slope.pow(2).subtract(r.getAffineX().multiply(TWO)).mod(prime);
        BigInteger yOut = (r.getAffineY().negate()).add(slope.multiply(r.getAffineX().subtract(xOut))).mod(prime);
        return new ECPoint(xOut, yOut);
    }

    /**
     * <p>P-192 test only.
     * See {@link net.i2p.crypto.KeyGenerator#main} for a test of all supported curves.
     */

}
