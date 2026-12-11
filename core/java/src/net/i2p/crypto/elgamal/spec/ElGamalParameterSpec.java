package net.i2p.crypto.elgamal.spec;

import java.math.BigInteger;
import java.security.spec.AlgorithmParameterSpec;

/**
 * <p>Copied from org.bouncycastle.jce.spec
 * This can't actually be passed to the BC provider, we would have to
 * use reflection to create a "real" org.bouncycasle.jce.spec.ElGamalParameterSpec.
 *
 * @since 0.9.18, moved from net.i2p.crypto in 0.9.25
 */
public class ElGamalParameterSpec implements AlgorithmParameterSpec {
    /** <p>The prime modulus. */
    private final BigInteger p;
    /** <p>The generator. */
    private final BigInteger g;

    /**
     * <p>Parameter set for Diffie-Hellman, using a prime modulus
     * <code>p</code> and a base generator <code>g</code>.
     *
     * @param p The prime modulus.
     * @param g The base generator.
     */
    public ElGamalParameterSpec(BigInteger p, BigInteger g) {
        this.p = p;
        this.g = g;
    }

    /**
     * <p>Returns the prime modulus <code>p</code>.
     *
     * @return the prime modulus <code>p</code>
     */
    public BigInteger getP() {
        return p;
    }

    /**
     * <p>Returns the base generator <code>g</code>.
     *
     * @return the base generator <code>g</code>
     */
    public BigInteger getG() {
        return g;
    }

    /**
     * <p>Returns a hash code for this parameter specification.
     *
     * @return the hash code
     * @since 0.9.25
     */
    @Override
    public int hashCode() {
        return p.hashCode() ^ g.hashCode();
    }

    /**
     * <p>Compares this ElGamal parameter spec to another object for equality.
     *
     * @param obj the object to compare
     * @return true if the objects are equal
     * @since 0.9.25
     */
    @Override
    public boolean equals(Object obj) {
        if (obj == null) return false;
        BigInteger op;
        BigInteger og;
        if (obj instanceof ElGamalParameterSpec) {
            ElGamalParameterSpec egps = (ElGamalParameterSpec) obj;
            op = egps.getP();
            og = egps.getG();
        } else {
            return false;
        }
        return p.equals(op) && g.equals(og);
    }
}
