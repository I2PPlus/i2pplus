package net.i2p.crypto.eddsa.spec;

import net.i2p.crypto.eddsa.math.GroupElement;

import java.security.spec.KeySpec;

/**
 * <p>EdDSA public key specification.
 *
 * @since 0.9.15
 */
public class EdDSAPublicKeySpec implements KeySpec {
    /** <p>The public key's point. */
    private final GroupElement A;
    /** <p>The negated point, computed on first use. */
    private GroupElement Aneg = null;
    /** <p>The curve parameters the key belongs to. */
    private final EdDSAParameterSpec spec;

    /**
     * <p>Create a new EdDSA public key specification from a byte array.
     *
     * @param pk the public key
     * @param spec the parameter specification for this key
     * @throws IllegalArgumentException if key length is wrong
     */
    public EdDSAPublicKeySpec(byte[] pk, EdDSAParameterSpec spec) {
        if (pk.length != spec.getCurve().getField().getb() / 8) throw new IllegalArgumentException("public-key length is wrong");

        this.A = new GroupElement(spec.getCurve(), pk);
        this.spec = spec;
    }

    /**
     * <p>Public key specification from a group element.
     *
     * @param aPoint The public key group element.
     * @param spec The parameter specification for this key.
     */
    public EdDSAPublicKeySpec(GroupElement aPoint, EdDSAParameterSpec spec) {
        this.A = aPoint;
        this.spec = spec;
    }

    /**
     * <p>Returns the public key group element.
     *
     * @return the public key group element
     */
    public GroupElement getA() {
        return A;
    }

    /**
     * <p>Returns the negation of the public key group element.
     * The result is lazily computed and cached.
     *
     * @return the negated public key group element
     */
    public GroupElement getNegativeA() {
        // Only read Aneg once, otherwise read re-ordering might occur between here and return. Requires all GroupElement's fields to be final.
        GroupElement ourAneg = Aneg;
        if (ourAneg == null) {
            ourAneg = A.negate();
            Aneg = ourAneg;
        }
        return ourAneg;
    }

    /**
     * <p>Returns the parameter specification for this key.
     *
     * @return the parameter specification
     */
    public EdDSAParameterSpec getParams() {
        return spec;
    }
}
