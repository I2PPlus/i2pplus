package net.i2p.crypto.eddsa.spec;

import net.i2p.crypto.eddsa.math.Curve;
import net.i2p.crypto.eddsa.math.GroupElement;
import net.i2p.crypto.eddsa.math.ScalarOps;

import java.io.Serializable;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.spec.AlgorithmParameterSpec;

/**
 * <p>Parameter specification for an EdDSA algorithm.
 *
 * @since 0.9.15
 */
public class EdDSAParameterSpec implements AlgorithmParameterSpec, Serializable {
    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 8274987108472012L;
    /** <p>The curve parameters. */
    private final Curve curve;
    /** <p>Hash algo. */
    private final String hashAlgo;
    /** <p>The scalar operations. */
    private final ScalarOps sc;
    /** <p>The base point. */
    private final GroupElement B;

    /**
     * <p>Create a new EdDSA parameter specification.
     *
     * @param curve the curve the parameters describe; its field size must match
     *              the hash output length
     * @param hashAlgo the JCA string for the hash algorithm
     * @param sc the parameter L represented as ScalarOps
     * @param b the parameter B
     * @throws IllegalArgumentException if hash algorithm is unsupported or length is wrong
     */
    public EdDSAParameterSpec(Curve curve, String hashAlgo, ScalarOps sc, GroupElement b) {
        try {
            MessageDigest hash = MessageDigest.getInstance(hashAlgo);
            // EdDSA hash function must produce 2b-bit output
            if (curve.getField().getb() / 4 != hash.getDigestLength()) throw new IllegalArgumentException("Hash output is not 2b-bit");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("Unsupported hash algorithm");
        }

        this.curve = curve;
        this.hashAlgo = hashAlgo;
        this.sc = sc;
        this.B = b;
    }

    /**
     * <p>Returns the curve used by this parameter specification.
     *
     * @return the curve parameters this spec was built with, never null
     */
    public Curve getCurve() {
        return curve;
    }

    /**
     * <p>Returns the JCA hash algorithm name.
     *
     * @return the hash algorithm name
     */
    public String getHashAlgorithm() {
        return hashAlgo;
    }

    /**
     * <p>Returns the scalar operations implementation.
     *
     * @return the scalar operations
     */
    public ScalarOps getScalarOps() {
        return sc;
    }

    /**
     * <p>Return the base (generator) point.
     *
     * @return the base (generator)
     */
    public GroupElement getB() {
        return B;
    }

    /**
     * <p>Returns a hash code for this parameter specification.
     *
     * @return the hash code
     * @since 0.9.25
     */
    @Override
    public int hashCode() {
        return hashAlgo.hashCode() ^ curve.hashCode() ^ B.hashCode();
    }

    /**
     * <p>Compares this parameter specification to another object for equality.
     *
     * @param o the object to compare
     * @return true if the objects are equal
     * @since 0.9.25
     */
    @Override
    public boolean equals(Object o) {
        if (o == this) return true;
        if (!(o instanceof EdDSAParameterSpec)) return false;
        EdDSAParameterSpec s = (EdDSAParameterSpec) o;
        return hashAlgo.equals(s.getHashAlgorithm()) && curve.equals(s.getCurve()) && B.equals(s.getB());
    }
}
