package org.bouncycastle.pqc.crypto.mlkem;

import org.bouncycastle.pqc.crypto.KEMParameters;

/**
 * <p>Parameters for ML-KEM (Module-Lattice Key Encapsulation Mechanism) algorithms.
 * Defines configuration for different ML-KEM security levels and variants.
 */
public class MLKEMParameters
    implements KEMParameters
{
    /**
     * <p>ml_kem_512.
     */
    public static final MLKEMParameters ml_kem_512 = new MLKEMParameters("ML-KEM-512", 2, 256);
    /**
     * <p>ml_kem_768.
     */
    public static final MLKEMParameters ml_kem_768 = new MLKEMParameters("ML-KEM-768", 3, 256);
    /**
     * <p>ml_kem_1024.
     */
    public static final MLKEMParameters ml_kem_1024 = new MLKEMParameters("ML-KEM-1024", 4, 256);

    /** <p>Name of the parameter set. */
    private final String name;
    /** <p>The security parameter k of the set. */
    private final int k;
    /** <p>Session key length of the set, in bytes. */
    private final int sessionKeySize;

    /**
     * <p>Names one parameter set.
     *
     * @param name the set's name
     * @param k the security parameter
     * @param sessionKeySize the session key length in bytes
     */
    private MLKEMParameters(String name, int k, int sessionKeySize)
    {
        this.name = name;
        this.k = k;
        this.sessionKeySize = sessionKeySize;
    }

    /**
     * <p>Return the standardized parameter-set name.
     *
     * @return the standardized name, for example ML-KEM-1024
     */
    public String getName()
    {
        return name;
    }

    /**
     * <p>Create an ML-KEM engine for this parameter set.
     *
     * @return a new engine sized for this parameter set's K value
     */
    public MLKEMEngine getEngine()
    {
        return new MLKEMEngine(k);
    }

    /**
     * <p>Return the encapsulated shared-secret size.
     *
     * @return the size of the encapsulated shared secret in bytes
     */
    public int getSessionKeySize()
    {
        return sessionKeySize;
    }
}
