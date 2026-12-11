package net.i2p.crypto;

/**
 * <p>Base signature algorithm type.
 *
 * @since 0.9.9
 */
public enum SigAlgo {
    /** <p>DSA signature. */
    DSA("DSA"),
    /** <p>EC signature. */
    EC("EC"),
    /** <p>EdDSA signature. */
    EdDSA("EdDSA"),
    /**
     * <p>For local use only, not for use in the network.
     */
    RSA("RSA"),
    /**
     * <p>For local use only, not for use in the network.
     *
     * @since 0.9.25
     */
    ElGamal("ElGamal");

    /** <p>Name of the signature algorithm. */
    private final String name;

    /**
     * <p>Creates a value with its algorithm name.
     *
     * @param name the algorithm name
     */
    SigAlgo(String name) {
        this.name = name;
    }

    /**
     * <p>The name of this signature algorithm.
     *
     * @return the algorithm name this constant was declared with, such as {@code EdDSA}
     */
    public String getName() {
        return name;
    }
}
