package net.i2p.crypto;

/**
 * <p>Base encryption algorithm type.
 *
 * @since 0.9.18
 */
public enum EncAlgo {
    /** <p>ElGamal encryption. */
    ELGAMAL("ElGamal"),
    /** <p>EC encryption. */
    EC("EC"),

    /**
     * <p>ECIES encryption.
     *
     * @since 0.9.38
     */
    ECIES("ECIES"),

    /**
     * <p>ECIES-MLKEM hybrid encryption.
     *
     * @since 0.9.67
     */
    ECIES_MLKEM("ECIES-MLKEM"),

    /**
     * <p>ECIES-MLKEM hybrid encryption (internal).
     *
     * @since 0.9.67
     */
    ECIES_MLKEM_INT("ECIES-MLKEM-Internal");

    /** <p>Name of the encryption algorithm. */
    private final String name;

    /**
     * <p>Creates a value with its algorithm name.
     *
     * @param name the algorithm name
     */
    EncAlgo(String name) {
        this.name = name;
    }

    /**
     * <p>The name of this encryption algorithm.
     *
     * @return the algorithm name this constant was declared with, such as
     *         {@code ECIES-MLKEM}, which is not always the same as the constant's own
     *         identifier
     */
    public String getName() {
        return name;
    }
}
