package org.bouncycastle.crypto;

import java.security.SecureRandom;

/**
 * <p>The base class for parameters to key generators.
 */
public class KeyGenerationParameters
{
    /** <p>Source of randomness for the generation. */
    private SecureRandom    random;
    /** <p>Strength the generated key should have. */
    private int             strength;

    /**
     * <p>Initialise the generator with a source of randomness
     * and a strength (in bits).
     *
     * @param random the random byte source.
     * @param strength the size, in bits, of the keys we want to produce.
     */
    public KeyGenerationParameters(
        SecureRandom    random,
        int             strength)
    {
        this.random = CryptoServicesRegistrar.getSecureRandom(random);
        this.strength = strength;
    }

    /**
     * <p>Return the random source associated with this
     * generator.
     *
     * @return the generators random source.
     */
    public SecureRandom getRandom()
    {
        return random;
    }

    /**
     * <p>Return the bit strength for keys produced by this generator,
     *
     * @return the strength of the keys this generator produces (in bits).
     */
    public int getStrength()
    {
        return strength;
    }
}
