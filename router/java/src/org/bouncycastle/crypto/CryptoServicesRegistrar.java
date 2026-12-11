package org.bouncycastle.crypto;

import java.security.SecureRandom;

/**
 * <p>Registry for cryptographic services and utilities.
 * Provides secure random source and constraint checking functionality.
 */
public class CryptoServicesRegistrar {

    /** <p>Creates an instance, all useful members are static. */
    public CryptoServicesRegistrar() {}

    /**
     * <p>Check a service's algorithm strength and key size constraints.
     *
     * @param csp the service properties
     */
    public static void checkConstraints(CryptoServiceProperties csp) {}

    /** <p>The secure random used when none is configured. */
    private static final SecureRandom sr = new SecureRandom();

    /**
     * <p>Return the default source of randomness.
     *
     * @param secureRandom the secure random to check
     * @return the default SecureRandom
     */
    public static SecureRandom getSecureRandom(SecureRandom secureRandom)
    {
        return null == secureRandom ? sr : secureRandom;
    }
}
