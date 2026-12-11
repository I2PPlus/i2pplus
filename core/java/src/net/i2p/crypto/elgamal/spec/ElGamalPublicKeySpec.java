package net.i2p.crypto.elgamal.spec;

import java.math.BigInteger;

/**
 * <p>This class specifies an ElGamal public key with its associated parameters.
 *
 * @see ElGamalPrivateKeySpec
 */
public class ElGamalPublicKeySpec extends ElGamalKeySpec {
    /** <p>The public value g^x mod p. */
    private final BigInteger y;

    /**
     * <p>ElGamal public key specification.
     *
     * @param y The public key value.
     * @param spec The ElGamal parameter specification.
     */
    public ElGamalPublicKeySpec(BigInteger y, ElGamalParameterSpec spec) {
        super(spec);

        this.y = y;
    }

    /**
     * <p>Returns the public value <code>y</code>.
     *
     * @return the public value <code>y</code>
     */
    public BigInteger getY() {
        return y;
    }
}
