package net.i2p.crypto.elgamal.spec;

import java.math.BigInteger;

/**
 * <p>This class specifies an ElGamal private key with its associated parameters.
 *
 * @see ElGamalPublicKeySpec
 */
public class ElGamalPrivateKeySpec extends ElGamalKeySpec {
    /** <p>The private exponent. */
    private final BigInteger x;

    /**
     * <p>ElGamal private key specification.
     *
     * @param x The private key value.
     * @param spec The ElGamal parameter specification.
     */
    public ElGamalPrivateKeySpec(BigInteger x, ElGamalParameterSpec spec) {
        super(spec);

        this.x = x;
    }

    /**
     * <p>Returns the private value <code>x</code>.
     *
     * @return the private value <code>x</code>
     */
    public BigInteger getX() {
        return x;
    }
}
