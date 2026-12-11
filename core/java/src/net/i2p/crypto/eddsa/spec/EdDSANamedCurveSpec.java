package net.i2p.crypto.eddsa.spec;

import net.i2p.crypto.eddsa.math.Curve;
import net.i2p.crypto.eddsa.math.GroupElement;
import net.i2p.crypto.eddsa.math.ScalarOps;

/**
 * <p>EdDSA Curve specification that can also be referred to by name.
 *
 */
public class EdDSANamedCurveSpec extends EdDSAParameterSpec {
    /** <p>The curve name. */
    private final String name;

    /**
     * <p>Create a named curve specification.
     *
     * @param name the curve name
     * @param curve the twisted Edwards curve, supplying the finite field and parameter d
     * @param hashAlgo the hash algorithm
     * @param sc the scalar ops
     * @param b the base point
     */
    public EdDSANamedCurveSpec(String name, Curve curve, String hashAlgo, ScalarOps sc, GroupElement b) {
        super(curve, hashAlgo, sc, b);
        this.name = name;
    }

    /**
     * <p>Return the curve name.
     *
     * @return the curve name
     */
    public String getName() {
        return name;
    }
}
