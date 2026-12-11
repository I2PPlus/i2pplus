package net.i2p.crypto.eddsa.math;

import java.io.Serializable;

/**
 * <p>Interface for scalar operations in EdDSA.
 *
 * @since 0.9.15
 */
public interface ScalarOps extends Serializable {
    /**
     * <p>Reduce the given scalar mod $l$.
     * <p>
     * From the Ed25519 paper:<br>
     * Here we interpret $2b$-bit strings in little-endian form as integers in
     * $\{0, 1,..., 2^{(2b)}-1\}$.
     *
     * @param s the scalar to reduce
     * @return $s \bmod l$
     */
    public byte[] reduce(byte[] s);

    /**
     * <p>$r = (a * b + c) \bmod l$.
     *
     * @param a the first multiplicand, a scalar in little-endian form
     * @param b the second multiplicand, a scalar in little-endian form
     * @param c the addend, a scalar in little-endian form
     * @return $(a*b + c) \bmod l$
     */
    public byte[] multiplyAndAdd(byte[] a, byte[] b, byte[] c);
}
