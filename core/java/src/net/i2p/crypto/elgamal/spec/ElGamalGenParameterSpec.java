package net.i2p.crypto.elgamal.spec;

import java.security.spec.AlgorithmParameterSpec;

/**
 * <p>Parameter specification for ElGamal key generation.
 * <p>
 * This class specifies the parameters used when generating ElGamal key pairs,
 * particularly the size of the prime modulus in bits. The prime size determines
 * the security level of the generated keys, with larger sizes providing stronger
 * cryptographic security at the cost of computational performance.
 */
public class ElGamalGenParameterSpec implements AlgorithmParameterSpec {
    /** <p>Bit size of the prime to generate. */
    private final int primeSize;

    /**
     * <p>Parameter set for ElGamal key generation.
     *
     * @param primeSize The size (in bits) of the prime modulus.
     */
    public ElGamalGenParameterSpec(int primeSize) {
        this.primeSize = primeSize;
    }

    /**
     * <p>Returns the size in bits of the prime modulus.
     *
     * @return the size in bits of the prime modulus
     */
    public int getPrimeSize() {
        return primeSize;
    }
}
